package com.dialbird.app.windows.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.i18n.DesktopAppLocale
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.DesktopDirectorySearch
import com.dialbird.app.ui.DialbirdRootApp
import com.dialbird.app.ui.LocalDesktopDirectorySearch
import com.dialbird.app.ui.LocalDesktopMuteToggle
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.LocalDesktopPrimaryWindow
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalLaunchDvrFolderPicker
import com.dialbird.app.ui.LocalLaunchLocalMediaFilePicker
import com.dialbird.app.ui.LocalLaunchLocalMediaFolderPicker
import com.dialbird.app.ui.LocalPlatformArtworkHost
import com.dialbird.app.ui.LocalRequestCompanionPairingReset
import com.dialbird.app.ui.LocalPlatformExtraOssComponents
import com.dialbird.app.ui.LocalPlatformSavedVideoSurface
import com.dialbird.app.ui.LocalPlatformVideoSurface
import com.dialbird.app.ui.LocalSavedRecordingPlayerFactory
import com.dialbird.app.ui.LocalToggleFullscreen
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.VideoBoundsPx
import com.dialbird.app.ui.settings.CompanionPairingResetDialog
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalCanForceOrientation
import com.dialbird.app.ui.theme.LocalDialbirdLocale
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.resolveDialbirdPalette
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.windows.desktop.player.WindowsLiveVideoSurface
import com.dialbird.app.windows.desktop.player.WindowsNativeWidCanvas
import com.dialbird.app.windows.desktop.player.WindowsSavedVideoSurface
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.AWTEvent
import java.awt.Desktop
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsConfiguration
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window
import java.awt.desktop.AppReopenedListener
import java.awt.desktop.QuitResponse
import java.awt.event.AWTEventListener
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowStateListener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/**
 * Pure desktop shell policies extracted for deterministic behavioral unit testing (replacing source-grep tests).
 */
internal object DesktopMainWindowPolicies {
    /**
     * P22-02: Compute usable work area for a specific screen while preserving
     * `maximumWindowBounds` for the primary monitor (keeps Linux panel/dock behavior).
     */
    fun usableBoundsForScreen(
        screenBounds: Rectangle,
        insets: java.awt.Insets,
        isDefaultScreen: Boolean,
        primaryMaximumWindowBounds: Rectangle?,
    ): Rectangle {
        if (isDefaultScreen && primaryMaximumWindowBounds != null &&
            primaryMaximumWindowBounds.width > 0 && primaryMaximumWindowBounds.height > 0
        ) {
            return Rectangle(primaryMaximumWindowBounds)
        }
        val x = screenBounds.x + insets.left
        val y = screenBounds.y + insets.top
        val w = (screenBounds.width - insets.left - insets.right).coerceAtLeast(1)
        val h = (screenBounds.height - insets.top - insets.bottom).coerceAtLeast(1)
        return Rectangle(x, y, w, h)
    }

    fun usableBoundsForConfig(config: GraphicsConfiguration?): Rectangle? {
        val ge = runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment() }.getOrNull() ?: return null
        val primaryMax = runCatching { ge.maximumWindowBounds }.getOrNull()
        val defaultConfig = runCatching { ge.defaultScreenDevice?.defaultConfiguration }.getOrNull()
        val target = config ?: defaultConfig ?: return primaryMax
        val isDefault = defaultConfig != null && target.device == defaultConfig.device
        val insets = runCatching { Toolkit.getDefaultToolkit().getScreenInsets(target) }.getOrNull()
            ?: java.awt.Insets(0, 0, 0, 0)
        return usableBoundsForScreen(target.bounds, insets, isDefault, primaryMax)
    }

    fun usableBoundsForPoint(point: Point?): Rectangle? {
        val ge = runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment() }.getOrNull() ?: return null
        val match = if (point != null) {
            runCatching {
                ge.screenDevices.mapNotNull { dev -> dev.defaultConfiguration }
                    .minByOrNull { cfg ->
                        val bounds = cfg.bounds
                        val dx = point.x.toLong() - point.x.coerceIn(bounds.x, bounds.x + bounds.width - 1)
                        val dy = point.y.toLong() - point.y.coerceIn(bounds.y, bounds.y + bounds.height - 1)
                        dx * dx + dy * dy
                    }
            }.getOrNull()
        } else null
        return usableBoundsForConfig(match)
    }

    /** VP0-02: LAN DVR pairing secret is visible/copyable ONLY when DVR is enabled AND parental/Kids is NOT restricted. */
    fun shouldAllowTrayPairingSecret(state: MainUiState, sessionLocked: Boolean = false): Boolean =
        !sessionLocked && state.enabledModules.effectiveDvr && !state.isMutationRestricted

    /** DSK-3: Hide/mute pop-out Multi-View windows while the session is locked or profile selection is active. */
    fun shouldSuppressPopOutWindows(state: MainUiState, sessionLocked: Boolean = false): Boolean =
        sessionLocked || state.showProfilePicker || state.isProfileSelectionRequired || state.isProfilePickerVisible

    /** VP0-02: Clear OS media-session metadata when the desktop session is locked (Win+L / screen lock). */
    fun buildMediaSessionState(
        state: MainUiState,
        slot0ActivelyPlaying: Boolean,
        sessionLocked: Boolean,
    ): WindowsSystemMediaControls.MediaState {
        if (sessionLocked || state.isProfilePickerVisible || state.isProfileSelectionRequired ||
            state.showProfilePicker || !state.singlePlayer.isSinglePlayerOpen || state.cast.isConnected
        ) {
            return WindowsSystemMediaControls.MediaState(active = false)
        }
        return WindowsSystemMediaControls.MediaState(
            active = true,
            title = state.singlePlayer.title,
            subtitle = state.singlePlayer.currentProgramTitle.ifBlank { state.singlePlayer.subtitle },
            isPlaying = slot0ActivelyPlaying,
            canSkip = state.singlePlayer.isLiveStream,
        )
    }

    /** Fallback for hosts without a separate composited player layer. */
    fun shouldSuppressNativeWidForOverlay(
        state: MainUiState,
        volumeOsdPercent: Int?,
        pairingResetOpen: Boolean = false,
    ): Boolean = volumeOsdPercent != null ||
        pairingResetOpen ||
        state.showProfilePicker ||
        state.showOnboardingOverlay ||
        state.showCastCredentialWarning ||
        state.lanSetup.isActive ||
        state.activeReminderBanner != null ||
        state.activeScoreAlert != null ||
        state.pendingForceRemoveRecording != null ||
        state.catchupDiagnostics.isLoading ||
        state.catchupDiagnostics.report != null ||
        state.activeSection == NavSection.SETTINGS ||
        state.singlePlayer.errorMessage != null ||
        state.singlePlayer.upNextCountdownSec > 0 ||
        state.playerEngineUnavailable

    /** Transient chrome must never change the video backend. */
    fun useNativePlayerLayer(
        windows: Boolean,
        optedIn: Boolean,
        supported: Boolean,
        playerOpen: Boolean,
        casting: Boolean,
        locked: Boolean,
    ): Boolean = windows && optedIn && supported && playerOpen && !casting && !locked

    /** VP1-DSK-17 / M256: Never hold a matched cinema refresh rate outside fullscreen or while hidden/minimized. */
    fun isAfrVideoActive(
        windowVisible: Boolean,
        windowMinimized: Boolean,
        state: MainUiState,
        isFullscreen: Boolean = true,
        windowFocused: Boolean = true,
    ): Boolean = windowVisible &&
        !windowMinimized &&
        windowFocused && isFullscreen &&
        !state.singlePlayer.isPaused &&
        state.singlePlayer.isSinglePlayerOpen &&
        state.singlePlayer.errorMessage == null

    /** Quantizes display-AFR video FPS to 0.01 fps so sub-hundredth jitter never churns AFR requests. */
    fun quantizeAfrFps(fps: Float): Float =
        if (fps.isFinite() && fps > 0f) (fps * 100f).roundToInt() / 100f else 0f

    /** D-20: Minimize-to-tray hides the window (which relocks via onHostWindowHiddenToTray); plain minimize relocks immediately. */
    fun handleWindowIconified(
        trayInstalled: Boolean,
        minimizeToTrayEnabled: Boolean,
        onHideToTray: () -> Unit,
        onRelockImmediately: () -> Unit,
    ) {
        if (trayInstalled && minimizeToTrayEnabled) {
            onHideToTray()
        } else {
            onRelockImmediately()
        }
    }
}

/** URI of the folder chosen in [pick]; null when cancelled or when the native dialog fails, so callers always get a result. */
internal suspend fun pickedFolderUriOrNull(pick: () -> java.io.File?): String? =
    runSuspendCatching { pick() }
        .onFailure { System.err.println("DVR folder picker failed: ${it.javaClass.simpleName}") }
        .getOrNull()?.toURI()?.toString()

/** G01: Read-only Local Media folder picker helper (strictly separate from writable DVR folder picker). */
internal suspend fun pickedLocalMediaFolderOrNull(pick: () -> java.io.File?): java.io.File? =
    runSuspendCatching { pick() }
        .onFailure { System.err.println("Local media folder picker failed: ${it.javaClass.simpleName}") }
        .getOrNull()
        ?.takeIf { it.isDirectory }

/** G01: Read-only Local Media single-file picker helper; authorizes ONLY the chosen file in [registry]. */
internal suspend fun pickedLocalMediaFileOrNull(
    registry: DesktopLocalMediaAccessRegistry,
    pick: () -> java.io.File?,
): java.io.File? =
    runSuspendCatching { pick() }
        .onFailure { System.err.println("Local media file picker failed: ${it.javaClass.simpleName}") }
        .getOrNull()
        ?.takeIf { it.isFile }
        ?.let { registry.authorizeSingleFile(it) }

@Composable
internal fun ApplicationScope.DesktopApplicationHost(
    services: DesktopAppServices,
    startFullscreen: Boolean = false,
) {
    val store = services.store
    val prefs = services.prefs
    val appScope = services.appScope
    val rawPlaybackEngine = services.rawPlaybackEngine
    val playbackEngine = services.playbackEngine
    val trayManager = services.trayManager
    val uiBridge = services.uiBridge
    val periodicSyncScheduler = services.periodicSyncScheduler
    val savedBounds = services.savedBounds

    var isVisible by remember { mutableStateOf(!services.startMinimized) }
    val clampedInitialSize = remember(savedBounds) {
        val savedPoint = (savedBounds.position as? WindowPosition.Absolute)?.let {
            Point(it.x.value.roundToInt(), it.y.value.roundToInt())
        }
        val maxBounds = DesktopMainWindowPolicies.usableBoundsForPoint(savedPoint)
        val maxW = maxBounds?.width?.takeIf { it > 0 }?.let {
            val inset = if (Platform.isLinux() || it <= 1024) 32 else 24
            (it - inset).coerceAtLeast(360)
        } ?: Int.MAX_VALUE
        val maxH = maxBounds?.height?.takeIf { it > 0 }?.let {
            val inset = if (Platform.isLinux() || it <= 640) 64 else 24
            (it - inset).coerceAtLeast(320)
        } ?: Int.MAX_VALUE
        DpSize(
            savedBounds.widthDp.coerceAtMost(maxW).dp,
            savedBounds.heightDp.coerceAtMost(maxH).dp,
        )
    }
    val windowState = rememberWindowState(
        placement = if (savedBounds.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
        position = savedBounds.position,
        size = clampedInitialSize,
    )
    val fullscreenState = remember(windowState) {
        DesktopFullscreenToggleState(
            windowState = windowState,
            initialPrePlacement = if (savedBounds.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
        )
    }
    LaunchedEffect(startFullscreen) {
        if (startFullscreen && !services.startMinimized && !fullscreenState.isFullscreen) {
            fullscreenState.enterFullscreen()
        }
    }
    var primaryWindow by remember { mutableStateOf<Window?>(null) }
    var primaryFocused by remember { mutableStateOf(false) }
    val uiState by store.uiState.collectAsState()
    val playbackSlots by playbackEngine.slots.collectAsState()
    val ioScope = rememberCoroutineScope()

    var popOutMultiViewWorkspace by remember { mutableStateOf(false) }
    var visiblePopOuts by remember { mutableStateOf<Set<java.awt.Window>>(emptySet()) }
    val popOutActive = visiblePopOuts.isNotEmpty()
    var poppedOutTileIndices by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var volumeOsdPercent by remember { mutableStateOf<Int?>(null) }
    var volumeOsdSeq by remember { mutableIntStateOf(0) }
    var preferNativeHdrSurface by remember { mutableStateOf(services.initialNativeHdrSurface) }
    var sessionLocked by remember { mutableStateOf(false) }
    val mediaInput = remember(store, appScope) {
        lateinit var input: DesktopMediaInput
        input = DesktopMediaInput(
            currentState = { store.uiState.value },
            canReachPlayer = {
                DesktopGlobalMediaKeys.allowsStartFromMediaButton(
                    windowVisible = input.isWindowVisibleAndUnminimized,
                    isActivelyPlaying = DesktopGlobalMediaKeys.isSlotActivelyPlaying(
                        rawPlaybackEngine.slots.value[0], store.uiState.value.singlePlayer.isPaused,
                    ),
                )
            },
            enqueue = { action -> appScope.launch { action() } },
        )
        input.updateWindowVisibility(visible = !services.startMinimized, minimized = false)
        input
    }
    SideEffect {
        mediaInput.updateWindowVisibility(visible = isVisible, minimized = windowState.isMinimized)
    }
    val dispatchMediaKey: (Int) -> Boolean = remember(mediaInput) {
        { code -> mediaInput.submit { DesktopMediaKeys.dispatch(store, code) } }
    }
    var showPairingReset by remember { mutableStateOf(false) }
    var pairingFingerprint by remember { mutableStateOf<String?>(null) }
    var fingerprintRequest by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val powerInhibitor = remember { DesktopPowerInhibitor() }
    val afrManager = remember(services.paths) {
        WindowsDisplayAfrManager(markerFile = java.io.File(services.paths.rootDir, "afr-auto-switch.marker"))
    }
    val mediaAndTaskbarBridge = remember { WindowsMediaAndTaskbarBridge() }
    val desktopWindowIcons = remember { DesktopPlayIcon.windowIcons }
    val shuttingDown = remember { AtomicBoolean(false) }
    val pendingQuitResponse = remember { AtomicReference<QuitResponse?>(null) }

    fun showVolumeOsd(fraction: Float) {
        val pct = (fraction * 100f).roundToInt().coerceIn(0, 100)
        // M179: Render transient volume changes via mpv's native OSD in WID mode instead of tearing down HWND/HDR.
        if (rawPlaybackEngine.isUsingNativeWidSurface(0)) {
            val locale = DesktopAppLocale.resolve(services.languageTagState.value)
            val strings = DesktopUiStrings.forLanguageTag(locale.toLanguageTag())
            rawPlaybackEngine.showTransientOsd(0, if (pct == 0) strings.mutedZero else strings.volumeFmt(pct), 1_400L)
            return
        }
        volumeOsdPercent = pct
        volumeOsdSeq++
    }

    LaunchedEffect(volumeOsdSeq) {
        if (volumeOsdPercent != null) {
            delay(1_400L)
            volumeOsdPercent = null
        }
    }

    fun raiseMainWindowOnEdt() {
        if (shuttingDown.get()) return
        val action = {
            windowState.isMinimized = false
            isVisible = true
            DesktopSingleInstanceCoordinator.raiseAwtWindow(trayManager.windowRef)
        }
        if (SwingUtilities.isEventDispatchThread()) {
            action()
        } else {
            SwingUtilities.invokeLater(action)
        }
    }

    DisposableEffect(Unit) {
        services.raiseExistingWindowCallback.set { raiseMainWindowOnEdt() }
        if (services.pendingRaiseBeforeUiReady.compareAndSet(true, false)) {
            raiseMainWindowOnEdt()
        }
        onDispose {
            services.raiseExistingWindowCallback.set(null)
            runCatching { mediaAndTaskbarBridge.close() }
            runCatching { afrManager.close() }
            runCatching { powerInhibitor.close() }
        }
    }

    // D-20 & VP0-02: locking the OS session (Windows WTS, Linux D-Bus, macOS screenIsLocked)
    // re-locks Parental Controls / Kids settings AND clears SMTC lock-screen metadata/controls.
    DisposableEffect(Unit) {
        val sessionLockMonitor = WindowsSessionLockMonitor.start(
            onSessionLocked = {
                mediaInput.lock()
                SwingUtilities.invokeLater {
                    sessionLocked = true
                    fingerprintRequest?.cancel()
                    pairingFingerprint = null
                    showPairingReset = false
                    store.relockOnHostDeactivated()
                }
            },
            onSessionUnlocked = {
                mediaInput.unlock()
                SwingUtilities.invokeLater { sessionLocked = false }
            },
        )
        onDispose {
            sessionLockMonitor?.close()
            mediaInput.lock()
        }
    }

    fun shutdownUiKeepDvrActive() {
        if (!shuttingDown.compareAndSet(false, true)) return
        services.singleInstanceLock?.beginShutdown()
        isVisible = false
        popOutMultiViewWorkspace = false
        poppedOutTileIndices = emptySet()
        runCatching { rawPlaybackEngine.detachNativeWindow(0) }
        runCatching { mediaAndTaskbarBridge.clearTaskbarProgress(trayManager.windowRef) }
        runCatching { trayManager.uninstall() }
        services.performShutdown(
            powerInhibitor = powerInhibitor,
            afrManager = afrManager,
            mediaAndTaskbarBridge = mediaAndTaskbarBridge,
            onCompleteOnEdt = {
                val quitResponse = pendingQuitResponse.getAndSet(null)
                if (quitResponse != null) {
                    runCatching { quitResponse.performQuit() }.onFailure { exitApplication() }
                } else {
                    exitApplication()
                }
            },
        )
    }

    // M176: Route macOS Cmd+Q through ordered shutdown and Dock click reopen through raiseMainWindowOnEdt.
    DisposableEffect(Unit) {
        if (!Desktop.isDesktopSupported()) {
            onDispose { }
        } else {
            val desktop = Desktop.getDesktop()
            val installedQuit = runCatching {
                if (desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
                    desktop.setQuitHandler { _, response ->
                        pendingQuitResponse.set(response)
                        if (!shuttingDown.get()) {
                            SwingUtilities.invokeLater { shutdownUiKeepDvrActive() }
                        }
                    }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            val reopenListener = AppReopenedListener { raiseMainWindowOnEdt() }
            val installedReopen = runCatching {
                if (desktop.isSupported(Desktop.Action.APP_EVENT_REOPENED)) {
                    desktop.addAppEventListener(reopenListener)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            onDispose {
                if (installedQuit) runCatching { desktop.setQuitHandler(null) }
                if (installedReopen) runCatching { desktop.removeAppEventListener(reopenListener) }
            }
        }
    }

    val toggleActiveSlotMute: () -> Unit = remember(store, uiBridge) {
        toggle@{
            val state = store.uiState.value
            if (!mediaInput.acceptsInput(state)) return@toggle
            val muted = when {
                state.singlePlayer.isSinglePlayerOpen -> uiBridge.toggleMuteSlot(0)
                store.savedRecordingPlaying.value -> uiBridge.toggleSavedPlayerMute() ?: return@toggle
                state.activeSection == NavSection.MULTI_VIEW -> {
                    val tile = state.multiView.availableAudioTile(state.multiView.audioPlayingTileIndex)
                    if (tile < 0) return@toggle
                    uiBridge.toggleMuteSlot(tile)
                }
                else -> uiBridge.toggleSavedPlayerMute() ?: return@toggle
            }
            showVolumeOsd(if (muted) 0f else uiBridge.getMediaVolumeFraction())
        }
    }

    val popOutsSuppressed = DesktopMainWindowPolicies.shouldSuppressPopOutWindows(uiState, sessionLocked)

    fun togglePopOutMultiViewWorkspace() {
        if (sessionLocked || !mediaInput.acceptsInput(store.uiState.value)) return
        if (uiState.activeSection == NavSection.MULTI_VIEW && uiState.multiView.tileChannels.isNotEmpty()) {
            popOutMultiViewWorkspace = !popOutMultiViewWorkspace
        }
    }

    fun togglePopOutTile(tileIndex: Int) {
        if (sessionLocked || !mediaInput.acceptsInput(store.uiState.value)) return
        val tiles = uiState.multiView.tileChannels
        if (uiState.activeSection != NavSection.MULTI_VIEW || tileIndex !in tiles.indices) return
        poppedOutTileIndices = if (tileIndex in poppedOutTileIndices) {
            poppedOutTileIndices - tileIndex
        } else {
            poppedOutTileIndices + tileIndex
        }
    }

    var popOutMutedSlotForSuppression by remember { mutableStateOf<Int?>(null) }
    val hasActiveMultiViewPopOut = popOutMultiViewWorkspace || poppedOutTileIndices.isNotEmpty()
    LaunchedEffect(
        popOutsSuppressed,
        hasActiveMultiViewPopOut,
        uiState.activeSection,
        uiState.singlePlayer.isSinglePlayerOpen,
        uiState.multiView.audioPlayingTileIndex,
    ) {
        if (popOutsSuppressed && hasActiveMultiViewPopOut &&
            uiState.activeSection == NavSection.MULTI_VIEW && !uiState.singlePlayer.isSinglePlayerOpen
        ) {
            val audioTile = uiState.multiView.availableAudioTile(uiState.multiView.audioPlayingTileIndex)
            if (audioTile >= 0 && rawPlaybackEngine.hasSlot(audioTile) && !rawPlaybackEngine.getSlotMute(audioTile)) {
                rawPlaybackEngine.setSlotMute(audioTile, true)
                popOutMutedSlotForSuppression = audioTile
            }
        } else if (!popOutsSuppressed) {
            val prevMutedSlot = popOutMutedSlotForSuppression
            if (prevMutedSlot != null) {
                popOutMutedSlotForSuppression = null
                val currentAudioTile = uiState.multiView.availableAudioTile(uiState.multiView.audioPlayingTileIndex)
                if (uiState.activeSection == NavSection.MULTI_VIEW &&
                    !uiState.singlePlayer.isSinglePlayerOpen &&
                    currentAudioTile == prevMutedSlot &&
                    rawPlaybackEngine.hasSlot(prevMutedSlot)
                ) {
                    rawPlaybackEngine.setSlotMute(prevMutedSlot, false)
                }
            }
        }
    }

    var nativePeerFailed by remember(preferNativeHdrSurface) { mutableStateOf(false) }

    LaunchedEffect(isVisible, popOutActive) {
        if (isVisible) {
            store.onHostWindowShownFromTray()
            withContext(Dispatchers.IO) { DesktopTimeZoneRefresher.refresh() }
            periodicSyncScheduler.nudge()
        } else {
            val playbackVisibleElsewhere = popOutActive
            store.onHostWindowHiddenToTray(playbackVisibleElsewhere = playbackVisibleElsewhere)
        }
    }

    LaunchedEffect(isVisible, windowState.isMinimized, popOutActive) {
        val playbackVisibleElsewhere = popOutActive
        val effectivelyHidden = !isVisible || windowState.isMinimized
        // M200: Pause frame rendering/readback when minimized OR hidden to tray (unless a pop-out window is visible).
        rawPlaybackEngine.setBackgroundAudioOnly(effectivelyHidden && !playbackVisibleElsewhere)
        uiBridge.setSavedVideoHidden(effectivelyHidden)
        store.setHostWindowHidden(
            hidden = effectivelyHidden,
            playbackVisibleElsewhere = playbackVisibleElsewhere,
        )
        if (!effectivelyHidden) {
            withContext(Dispatchers.IO) { DesktopTimeZoneRefresher.refresh() }
            periodicSyncScheduler.nudge()
        }
    }

    LaunchedEffect(uiState.captionStyle) {
        rawPlaybackEngine.updateCaptionStyle(uiState.captionStyle)
    }

    LaunchedEffect(uiState.activeSection, uiState.multiView.tileChannels.size) {
        val tileCount = uiState.multiView.tileChannels.size
        if (uiState.activeSection != NavSection.MULTI_VIEW || tileCount == 0) {
            popOutMultiViewWorkspace = false
            poppedOutTileIndices = emptySet()
        } else if (poppedOutTileIndices.any { it !in 0 until tileCount }) {
            poppedOutTileIndices = poppedOutTileIndices.filterTo(LinkedHashSet()) { it in 0 until tileCount }
        }
    }

    // VP1-DSK-11: Gate display sleep inhibition on visible active playback; hold system-only wake for background audio.
    val anyWindowVisible = (isVisible && !windowState.isMinimized) || popOutActive
    val savedKeepAwakeCount by com.dialbird.app.ui.DesktopKeepAwakeRegistry.activeCount.collectAsState()
    val savedRecordingKeepAwake = savedKeepAwakeCount > 0
    // VP1-DSK-11 / M212: Key sleep-inhibitor evaluation on live window visibility so minimizing releases display wake.
    val displaySleepInhibit = remember(uiState, playbackSlots, anyWindowVisible, popOutActive, savedRecordingKeepAwake) {
        DesktopPowerInhibitor.shouldInhibitDesktopSleep(
            state = uiState,
            slots = playbackSlots,
            popOutMultiViewActive = popOutActive,
            windowVisible = anyWindowVisible,
            savedRecordingKeepAwake = savedRecordingKeepAwake,
        )
    }
    val systemSleepInhibit = remember(uiState, playbackSlots, popOutActive, savedRecordingKeepAwake) {
        DesktopPowerInhibitor.shouldInhibitDesktopSystemSleep(
            state = uiState,
            slots = playbackSlots,
            popOutMultiViewActive = popOutActive,
            savedRecordingKeepAwake = savedRecordingKeepAwake,
        )
    }
    val latestSleepState by rememberUpdatedState(displaySleepInhibit to systemSleepInhibit)
    LaunchedEffect(powerInhibitor) {
        snapshotFlow { latestSleepState }
            .distinctUntilChanged()
            .collect { (displayActive, systemActive) ->
                powerInhibitor.updatePlaybackActive(displayActive = displayActive, systemActive = systemActive)
            }
    }

    val slot0ActivelyPlaying = DesktopGlobalMediaKeys.isSlotActivelyPlaying(
        slot = playbackSlots[0],
        isPaused = uiState.singlePlayer.isPaused,
    )
    val latestSlot0ActivelyPlaying by rememberUpdatedState(slot0ActivelyPlaying)
    val latestSessionLocked by rememberUpdatedState(sessionLocked)
    val globalMediaKeys = remember(mediaInput) {
        DesktopGlobalMediaKeys.createForCurrentOs { vkCode -> dispatchMediaKey(vkCode) }
    }
    DisposableEffect(globalMediaKeys) {
        onDispose { globalMediaKeys.close() }
    }
    LaunchedEffect(globalMediaKeys) {
        snapshotFlow {
            !latestSessionLocked && mediaInput.acceptsInput(uiState) && DesktopGlobalMediaKeys.shouldHoldMediaKeys(
                isSinglePlayerOpen = uiState.singlePlayer.isSinglePlayerOpen,
                isCasting = uiState.cast.isConnected,
                isActivelyPlaying = latestSlot0ActivelyPlaying,
            )
        }
            .distinctUntilChanged()
            .collect { hold -> withContext(Dispatchers.IO) { globalMediaKeys.setActive(hold) } }
    }

    val systemMediaControls = remember {
        WindowsSystemMediaControls(
            backendFactory = {
                WindowsSystemMediaControls.defaultBackendForCurrentOs {
                    mediaInput.submitRaise { raiseMainWindowOnEdt() }
                }
            },
            onButton = { button ->
                mediaInput.submit {
                    val slot0PlayingNow = DesktopGlobalMediaKeys.isSlotActivelyPlaying(
                        rawPlaybackEngine.slots.value[0],
                        store.uiState.value.singlePlayer.isPaused,
                    )
                    WindowsSystemMediaControls.dispatch(
                        store,
                        button,
                        isPlaying = slot0PlayingNow,
                        allowStart = DesktopGlobalMediaKeys.allowsStartFromMediaButton(
                            windowVisible = mediaInput.isWindowVisibleAndUnminimized,
                            isActivelyPlaying = slot0PlayingNow,
                        ),
                    )
                }
            },
        )
    }
    DisposableEffect(systemMediaControls) {
        onDispose { systemMediaControls.close() }
    }
    val mediaSessionState = DesktopMainWindowPolicies.buildMediaSessionState(
        state = uiState,
        slot0ActivelyPlaying = slot0ActivelyPlaying,
        sessionLocked = sessionLocked,
    )
    val latestMediaSessionActive by rememberUpdatedState(mediaSessionState.active)
    LaunchedEffect(systemMediaControls, primaryWindow, mediaSessionState) {
        systemMediaControls.update(primaryWindow, mediaSessionState)
    }

    // M12 / P106 / P123: track monitor moves and display-configuration changes without recomposing on every drag frame.
    var displayTopologyRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(primaryWindow) {
        val w = primaryWindow ?: return@DisposableEffect onDispose {}
        fun displaySignature() = runCatching {
            val gc = w.graphicsConfiguration
            val dev = gc?.device
            val dm = dev?.displayMode
            val scale = gc?.defaultTransform
            "${dev?.iDstring.orEmpty()}|${dm?.width}x${dm?.height}@${dm?.refreshRate}|${scale?.scaleX}x${scale?.scaleY}"
        }.getOrDefault("")
        var lastDisplaySig = displaySignature()
        fun maybeBumpTopology() {
            val nextSig = displaySignature()
            if (nextSig != lastDisplaySig) {
                lastDisplaySig = nextSig
                rawPlaybackEngine.displayHdrController.onDisplayTopologyChanged()
                displayTopologyRevision++
            }
        }
        val isWindows = com.sun.jna.Platform.isWindows()
        val compListener = if (isWindows) {
            object : java.awt.event.ComponentAdapter() {
                override fun componentMoved(e: java.awt.event.ComponentEvent?) = maybeBumpTopology()
                override fun componentResized(e: java.awt.event.ComponentEvent?) = maybeBumpTopology()
            }
        } else {
            null
        }
        val gcListener = java.beans.PropertyChangeListener { maybeBumpTopology() }
        if (compListener != null) w.addComponentListener(compListener)
        w.addPropertyChangeListener("graphicsConfiguration", gcListener)
        onDispose {
            if (compListener != null) w.removeComponentListener(compListener)
            w.removePropertyChangeListener("graphicsConfiguration", gcListener)
        }
    }

    // VP1-DSK-17: Require visible, unminimized window before holding a cinema AFR refresh rate.
    val currentAfrRequest by rememberUpdatedState(
        WindowsDisplayAfrManager.AfrUpdateRequest(
            afrMode = uiState.afrMode,
            afrScope = uiState.afrScope,
            videoActive = DesktopMainWindowPolicies.isAfrVideoActive(
                windowVisible = isVisible,
                windowMinimized = windowState.isMinimized,
                state = uiState,
                isFullscreen = fullscreenState.isFullscreen,
                windowFocused = primaryFocused && !sessionLocked,
            ),
            isLiveStream = uiState.singlePlayer.isLiveStream,
            videoFpsFloat = DesktopMainWindowPolicies.quantizeAfrFps(
                playbackSlots[0]?.videoFpsFloat?.takeIf { it > 1f }
                    ?: uiState.singlePlayer.decodedFpsFloat,
            ),
            isMultiView = uiState.activeSection == NavSection.MULTI_VIEW && !uiState.singlePlayer.isSinglePlayerOpen,
            isCasting = uiState.cast.isConnected,
            holdTransition = uiState.activeSection == NavSection.SETTINGS ||
                uiState.showOnboardingOverlay ||
                uiState.showProfilePicker ||
                uiState.showCastCredentialWarning ||
                uiState.lanSetup.isActive ||
                uiState.activeReminderBanner != null ||
                uiState.catchupDiagnostics.isLoading ||
                uiState.catchupDiagnostics.report != null,
            window = primaryWindow,
            displayTopologyRevision = displayTopologyRevision,
        ),
    )
    DisposableEffect(uiBridge, fullscreenState) {
        // The AFR collector below releases the display immediately when fullscreen ends.
        uiBridge.onExternalPlayerStarted = fullscreenState::exitFullscreen
        onDispose { uiBridge.onExternalPlayerStarted = null }
    }
    val afrSwitchDelay by rememberUpdatedState(uiState.afrSwitchDelayMs)
    LaunchedEffect(afrManager) {
        snapshotFlow { currentAfrRequest to afrSwitchDelay }
            .distinctUntilChanged()
            .collectLatest { (req, delayMs) ->
                if (req.videoActive && !req.holdTransition && req.videoFpsFloat > 1f &&
                    req.afrMode != com.dialbird.app.player.AfrMode.OFF
                ) delay(delayMs.coerceAtLeast(0).toLong())
                afrManager.updateForPlaybackAsync(req)
            }
    }

    // VP2-DSK-05: Only run the 1s ITaskbarList3 shell progress loop on Windows, keyed on minimal
    // derived state rather than the whole uiState.singlePlayer / recordings / downloads snapshots.
    val latestUiStateForTaskbar by rememberUpdatedState(uiState)
    val taskbarSinglePlayerOpen = uiState.singlePlayer.isSinglePlayerOpen
    val taskbarActiveChannelId = uiState.singlePlayer.activeChannelId
    val taskbarActiveTitle = uiState.singlePlayer.title
    val taskbarSinglePlayerPaused = uiState.singlePlayer.isPaused
    val taskbarActiveRecordingCount = uiState.recordings.count { it.status == Recording.ACTIVE }
    val taskbarActiveDownloadCount = uiState.vodDownloads.count { it.status == VodDownloadEntity.STATUS_DOWNLOADING }
    val taskbarCastConnected = uiState.cast.isConnected
    val taskbarSlot0Playing = playbackSlots[0]?.isPlaying == true
    val taskbarSlot0Buffering = playbackSlots[0]?.isBuffering == true
    LaunchedEffect(
        taskbarSinglePlayerOpen,
        taskbarActiveChannelId,
        taskbarActiveTitle,
        taskbarSinglePlayerPaused,
        taskbarActiveRecordingCount,
        taskbarActiveDownloadCount,
        taskbarCastConnected,
        uiState.vodDownloads.count { it.status == VodDownloadEntity.STATUS_PAUSED },
        isVisible,
        windowState.isMinimized,
        taskbarSlot0Playing,
        taskbarSlot0Buffering,
        primaryWindow,
    ) {
        if (!Platform.isWindows()) return@LaunchedEffect
        val win = primaryWindow
        if (!isVisible) {
            mediaAndTaskbarBridge.clearTaskbarProgress(win)
            return@LaunchedEffect
        }
        val hasPeriodicWork = taskbarSinglePlayerOpen ||
            taskbarActiveRecordingCount > 0 ||
            taskbarActiveDownloadCount > 0
        while (true) {
            val slot0 = if (playbackEngine.hasSlot(0)) playbackEngine.acquireSlot(0) else null
            val posMs = slot0?.currentPositionMs()?.takeIf { it >= 0L } ?: 0L
            val durMs = slot0?.durationMs()?.takeIf { it > 0L } ?: 0L
            mediaAndTaskbarBridge.updateFromUiState(
                window = win,
                state = latestUiStateForTaskbar,
                playbackPositionMs = posMs,
                playbackDurationMs = durMs,
            )
            if (!hasPeriodicWork) break
            delay(1_000L)
        }
    }

    @OptIn(FlowPreview::class)
    LaunchedEffect(windowState) {
        snapshotFlow {
            WindowBoundsSnapshot(
                placement = windowState.placement,
                x = (windowState.position as? WindowPosition.Absolute)?.x?.value?.toInt(),
                y = (windowState.position as? WindowPosition.Absolute)?.y?.value?.toInt(),
                w = windowState.size.width.value.toInt(),
                h = windowState.size.height.value.toInt(),
            )
        }
            .debounce(400L)
            .collect { snap ->
                if (snap.placement == WindowPlacement.Fullscreen) return@collect
                withContext(Dispatchers.IO) {
                    prefs.edit {
                        putBoolean(PREF_WIN_MAX, snap.placement == WindowPlacement.Maximized)
                        if (snap.placement == WindowPlacement.Floating && snap.w >= 480 && snap.h >= 320) {
                            putInt(PREF_WIN_W, snap.w)
                            putInt(PREF_WIN_H, snap.h)
                            if (snap.x != null && snap.y != null) {
                                putInt(PREF_WIN_X, snap.x)
                                putInt(PREF_WIN_Y, snap.y)
                            }
                        }
                    }
                }
            }
    }

    val activeTimeZone = remember(uiState.useDeviceLocalTimezone, uiState.manualTimezoneId, SystemTimeZoneRevision.current) {
        resolveDisplayTimeZone(uiState.useDeviceLocalTimezone, uiState.manualTimezoneId)
    }
    LaunchedEffect(store) {
        reconcileDvrOnTimeZoneChange(snapshotFlow { SystemTimeZoneRevision.current }) {
            store.storePlatform.reconcileAlarmsAndRecordings()
        }
    }
    var systemDark by remember { mutableStateOf(true) }
    var motionEnabled by remember { mutableStateOf(true) }
    var minuteClockEpochMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        var lastTickMs = System.currentTimeMillis()
        while (true) {
            val now = System.currentTimeMillis()
            if (now - lastTickMs > 3L * 60_000L || now < lastTickMs) {
                withContext(Dispatchers.IO) { DesktopTimeZoneRefresher.refresh() }
                periodicSyncScheduler.nudge()
            }
            lastTickMs = now
            minuteClockEpochMs = now
            val toNextMinute = (60_000L - (now % 60_000L)).coerceIn(1_000L, 60_000L)
            delay(toNextMinute)
        }
    }
    // VP1-DSK-12: Track OS dark mode across Windows, Linux (XDG Portal), and macOS.
    // Pause polling while hidden to tray or minimized, and re-probe immediately on restore.
    LaunchedEffect(uiState.themeMode, isVisible, windowState.isMinimized) {
        if (uiState.themeMode != AppThemeMode.SYSTEM || !isVisible || windowState.isMinimized) {
            return@LaunchedEffect
        }
        val pollIntervalMs = DesktopOsDarkModeMonitor.pollIntervalMs()
        while (true) {
            val latestDark = withContext(Dispatchers.IO) { DesktopOsDarkModeMonitor.isSystemDarkMode() }
            if (latestDark != systemDark) {
                systemDark = latestDark
            }
            delay(pollIntervalMs)
        }
    }
    LaunchedEffect(isVisible, windowState.isMinimized, primaryFocused) {
        if (!isVisible || windowState.isMinimized) return@LaunchedEffect
        val latestMotionEnabled = withContext(Dispatchers.IO) {
            DesktopReducedMotionProbe.isMotionEnabled()
        }
        if (latestMotionEnabled != motionEnabled) {
            motionEnabled = latestMotionEnabled
        }
    }
    LaunchedEffect(services.languageTagState.value) {
        withContext(Dispatchers.IO) {
            runSuspendCatching { services.strings.prewarm(services.languageTagState.value) }
            runSuspendCatching { DesktopReminderAlarms.prewarm(services.languageTagState.value) }
        }
    }
    val activePalette = remember(
        uiState.themeMode,
        systemDark,
        minuteClockEpochMs,
        activeTimeZone,
        uiState.themeLightStartMin,
        uiState.themeDarkStartMin,
    ) {
        resolveDialbirdPalette(
            mode = uiState.themeMode,
            systemDark = systemDark,
            nowMs = if (uiState.themeMode == AppThemeMode.SCHEDULED) minuteClockEpochMs else 0L,
            timeZone = activeTimeZone,
            lightStartMin = uiState.themeLightStartMin,
            darkStartMin = uiState.themeDarkStartMin,
        )
    }
    val activeLocale = remember(services.languageTagState.value) {
        DesktopAppLocale.resolve(services.languageTagState.value)
    }

    val activeCount = uiState.recordings.count { it.status == Recording.ACTIVE }
    val scheduledCount = uiState.recordings.count { it.status == Recording.SCHEDULED }
    val canCopyPairingSecret = DesktopMainWindowPolicies.shouldAllowTrayPairingSecret(uiState, sessionLocked)
    fun pairingAllowedNow() = DesktopMainWindowPolicies.shouldAllowTrayPairingSecret(store.uiState.value, sessionLocked)
    LaunchedEffect(canCopyPairingSecret, uiState.activeProfile.id) {
        fingerprintRequest?.cancel()
        pairingFingerprint = null
    }

    // VP0-02: Gate tray pairing secret visibility AND action on !isMutationRestricted and use sensitive Win32 clipboard.
    DisposableEffect(Unit) {
        val installed = trayManager.install(
            onOpen = { raiseMainWindowOnEdt() },
            onTogglePause = { mediaInput.submit(fromTray = true) { store.togglePauseSinglePlayer() } },
            onPopOutMultiView = {
                if (mediaInput.acceptsInput(store.uiState.value)) togglePopOutMultiViewWorkspace()
            },
            onQuit = { shutdownUiKeepDvrActive() },
            onToggleNativeHdrSurface = { enabled ->
                preferNativeHdrSurface = Platform.isWindows() && enabled
            },
            onCopyPairingSecret = {
                val secret = services.companionPairingSecret
                if (secret != null &&
                    services.isPairingSecretCopyReady() &&
                    pairingAllowedNow()
                ) {
                    DesktopTrayManager.copySensitiveTextToClipboard(secret)
                    fingerprintRequest?.cancel()
                    val profileId = store.uiState.value.activeProfile.id
                    fingerprintRequest = ioScope.launch {
                        val fingerprint = withContext(Dispatchers.IO) {
                            runSuspendCatching {
                                val (_, chain) = com.dialbird.app.data.config.PairingTls.loadOrCreateCompanionServerIdentity()
                                com.dialbird.app.data.config.PairingTls.certificateFingerprintCompact(chain.first())
                            }.getOrNull()
                        }
                        if (fingerprint != null && pairingAllowedNow() && store.uiState.value.activeProfile.id == profileId) {
                            raiseMainWindowOnEdt()
                            pairingFingerprint = fingerprint
                        }
                    }
                }
            },
            initialLanguageTag = activeLocale.toLanguageTag(),
            copyPairingSecretVisible = canCopyPairingSecret,
            canCopyPairingSecret = {
                services.isPairingSecretCopyReady() && pairingAllowedNow()
            },
            onResetPairing = {
                SwingUtilities.invokeLater {
                    if (pairingAllowedNow()) {
                        fingerprintRequest?.cancel()
                        pairingFingerprint = null
                        showPairingReset = true
                        raiseMainWindowOnEdt()
                    }
                }
            },
            canResetPairing = { pairingAllowedNow() },
        )
        if (!installed && !isVisible) {
            isVisible = true
        }
        onDispose { trayManager.uninstall() }
    }
    LaunchedEffect(activeLocale) {
        trayManager.updateLocale(activeLocale.toLanguageTag())
    }
    LaunchedEffect(activeCount, scheduledCount) {
        trayManager.updateDvrSummary(activeCount, scheduledCount)
    }
    LaunchedEffect(canCopyPairingSecret) {
        trayManager.setCopyPairingSecretVisible(canCopyPairingSecret)
    }
    LaunchedEffect(
        uiState.singlePlayer.isSinglePlayerOpen,
        uiState.singlePlayer.isPaused,
        uiState.activeSection,
        uiState.multiView.tileChannels.size,
    ) {
        trayManager.updatePlaybackAndMultiViewState(
            isPlayerOpen = uiState.singlePlayer.isSinglePlayerOpen,
            isPaused = uiState.singlePlayer.isPaused,
            hasMultiViewTiles = uiState.activeSection == NavSection.MULTI_VIEW && uiState.multiView.tileChannels.isNotEmpty(),
        )
    }

    val activeDesktopStrings = remember(activeLocale) {
        DesktopUiStrings.forLanguageTag(activeLocale.toLanguageTag())
    }
    val smtcHandlingActiveProvider = remember {
        { systemMediaControls.isBackendAttached && latestMediaSessionActive }
    }

    val directorySearch = remember { DesktopDirectorySearch() }
    val closeMainWindow: () -> Unit = {
        if (trayManager.resolveCloseBehavior() == DesktopTrayManager.CloseBehavior.HIDE_TO_TRAY) {
            isVisible = false
        } else {
            shutdownUiKeepDvrActive()
        }
    }
    val desktopKeys: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = { ev ->
        if (fullscreenState.handleKeyEvent(ev) || directorySearch.handleKeyEvent(ev)) {
            true
        } else {
            val primaryMod = ev.isCtrlPressed || (Platform.isMac() && ev.isMetaPressed)
            val popOutKey = ev.type == KeyEventType.KeyDown && primaryMod && ev.isShiftPressed &&
                !ev.isAltPressed && ev.dialbirdRepeatCount == 0
            when {
                popOutKey && ev.key == Key.M -> {
                    togglePopOutMultiViewWorkspace()
                    true
                }
                popOutKey && ev.key == Key.One -> {
                    togglePopOutTile(0)
                    true
                }
                popOutKey && ev.key == Key.Two -> {
                    togglePopOutTile(1)
                    true
                }
                popOutKey && ev.key == Key.Three -> {
                    togglePopOutTile(2)
                    true
                }
                popOutKey && ev.key == Key.Four -> {
                    togglePopOutTile(3)
                    true
                }
                else -> false
            }
        }
    }
    Window(
        onCloseRequest = closeMainWindow,
        visible = isVisible,
        state = windowState,
        title = "Dialbird",
        onPreviewKeyEvent = desktopKeys,
        onKeyEvent = fullscreenState::handleUnconsumedKey,
    ) {
        LaunchedEffect(window) {
            primaryWindow = window
            trayManager.windowRef = window
            // LNX-04 / P22-02: Clamp minimum window size and bounds to the window's own monitor work area.
            val usableBounds = DesktopMainWindowPolicies.usableBoundsForConfig(window.graphicsConfiguration)
            val minW = usableBounds?.width?.takeIf { it > 0 }
                ?.let { minOf(840, (it * 0.92).toInt()).coerceAtLeast(360) } ?: 840
            val minH = usableBounds?.height?.takeIf { it > 0 }
                ?.let { minOf(540, (it * 0.92).toInt()).coerceAtLeast(320) } ?: 540
            window.minimumSize = Dimension(minW, minH)
            usableBounds?.takeIf {
                windowState.placement == WindowPlacement.Floating && !(startFullscreen && !services.startMinimized)
            }?.let { ub ->
                val targetW = window.width.coerceAtMost((ub.width - 24).coerceAtLeast(minW))
                val targetH = window.height.coerceAtMost((ub.height - 48).coerceAtLeast(minH))
                if (targetW != window.width || targetH != window.height) {
                    window.setSize(targetW, targetH)
                }
                val clampedX = window.x.coerceIn(ub.x, (ub.x + ub.width - targetW).coerceAtLeast(ub.x))
                val clampedY = window.y.coerceIn(ub.y, (ub.y + ub.height - targetH).coerceAtLeast(ub.y))
                if (clampedX != window.x || clampedY != window.y) {
                    window.setLocation(clampedX, clampedY)
                }
            }
            // A hidden launch has no foreground owner until the first actual show.
            snapshotFlow { isVisible && !windowState.isMinimized }.first { it }
            val renderer = window.renderApi
            java.util.logging.Logger.getLogger("com.dialbird.app.desktop").info("Desktop Skiko renderer: $renderer")
            store.onForegroundStart()
        }

        // VP2-DSK-06, VP2-DSK-09 & H42: refresh OS timezone off-EDT, clear stale tray click action,
        // and periodically trigger stale Plex route re-race on focus after laptop roaming/sleep.
        val lastFocusRouteCheckMs = remember { AtomicLong(monotonicNowMs()) }
        DisposableEffect(window) {
            window.iconImages = desktopWindowIcons
            primaryFocused = window.isFocused
            val focusListener = object : WindowAdapter() {
                override fun windowLostFocus(e: WindowEvent?) {
                    fullscreenState.cancelPendingEscape()
                    primaryFocused = e?.oppositeWindow?.owner === window
                }

                override fun windowGainedFocus(e: WindowEvent?) {
                    primaryFocused = true
                    trayManager.clearPendingNotificationAction()
                    ioScope.launch(Dispatchers.IO) { DesktopTimeZoneRefresher.refresh() }
                    val nowMs = monotonicNowMs()
                    val prevMs = lastFocusRouteCheckMs.get()
                    if (nowMs - prevMs >= 60_000L && lastFocusRouteCheckMs.compareAndSet(prevMs, nowMs)) {
                        store.onHostWindowRefocused()
                    }
                }
            }
            window.addWindowFocusListener(focusListener)
            onDispose { window.removeWindowFocusListener(focusListener) }
        }

        DisposableEffect(window) {
            val stateListener = WindowStateListener { e ->
                val iconified = (e.newState and Frame.ICONIFIED) != 0 && (e.oldState and Frame.ICONIFIED) == 0
                if (iconified) {
                    DesktopMainWindowPolicies.handleWindowIconified(
                        trayInstalled = trayManager.isInstalled,
                        minimizeToTrayEnabled = trayManager.isMinimizeToTrayEnabled(),
                        onHideToTray = { SwingUtilities.invokeLater { isVisible = false } },
                        onRelockImmediately = { store.relockOnHostDeactivated() },
                    )
                }
            }
            window.addWindowStateListener(stateListener)
            onDispose { window.removeWindowStateListener(stateListener) }
        }

        val savedRecordingPlaying by store.savedRecordingPlaying.collectAsState()
        val isPlaybackActiveForCursor = savedRecordingPlaying || uiState.singlePlayer.isSinglePlayerOpen ||
            (uiState.activeSection == NavSection.MULTI_VIEW && uiState.multiView.tileChannels.isNotEmpty())
        var fullscreenIdle by remember(fullscreenState.isFullscreen) { mutableStateOf(false) }
        DesktopIdleCursorEffect(
            window = window,
            isFullscreen = fullscreenState.isFullscreen,
            isPlaybackActive = isPlaybackActiveForCursor && isVisible && !windowState.isMinimized,
            onIdleChanged = { fullscreenIdle = it },
        )

        // D-20: inactivity parental / Kids-settings auto-relock using monotonic clock and app-wide AWT input events.
        val lastUserActivityMs = remember { AtomicLong(monotonicNowMs()) }
        DisposableEffect(Unit) {
            if (GraphicsEnvironment.isHeadless()) {
                onDispose { }
            } else {
                val toolkit = Toolkit.getDefaultToolkit()
                val activityListener = AWTEventListener { lastUserActivityMs.set(monotonicNowMs()) }
                toolkit.addAWTEventListener(
                    activityListener,
                    AWTEvent.MOUSE_EVENT_MASK or
                        AWTEvent.MOUSE_MOTION_EVENT_MASK or
                        AWTEvent.MOUSE_WHEEL_EVENT_MASK or
                        AWTEvent.KEY_EVENT_MASK,
                )
                onDispose { toolkit.removeAWTEventListener(activityListener) }
            }
        }
        val idleRelockUnlocked = ParentalIdleRelockPolicy.hasUnlockedState(
            parentUnlocked = uiState.parent.unlocked,
            kidsSettingsUnlocked = uiState.kidsSettingsUnlocked,
            activeProfileIsKids = uiState.activeProfile.isKidsProfile,
        )
        val idleRelockVideoPlaying = ParentalIdleRelockPolicy.isVideoPlaying(uiState)
        val idleRelockPlaybackActive = idleRelockVideoPlaying || savedRecordingPlaying
        LaunchedEffect(uiState.parentalIdleRelockMinutes, idleRelockUnlocked, idleRelockPlaybackActive) {
            lastUserActivityMs.set(monotonicNowMs())
            ParentalIdleRelockPolicy.runTimer(
                minutes = uiState.parentalIdleRelockMinutes,
                hasUnlockedState = idleRelockUnlocked,
                playbackActive = idleRelockPlaybackActive,
                nowMs = ::monotonicNowMs,
                lastActivityMs = lastUserActivityMs::get,
                relock = store::relockOnHostDeactivated,
            )
        }

        DisposableEffect(window, store, isVisible) {
            val mediaHook = if (Platform.isWindows() && isVisible) {
                Win32MediaKeyHook.install(
                    window = window,
                    isSmtcHandlingActive = smtcHandlingActiveProvider,
                    onMediaKey = dispatchMediaKey,
                )
            } else {
                null
            }
            onDispose { mediaHook?.close() }
        }

        if (Platform.isWindows()) {
            LaunchedEffect(window, activePalette.isDark, isVisible) {
                if (isVisible) {
                    Win32WindowStyle.applyTitlebarTheme(window, activePalette.isDark)
                }
            }
        }

        val isMultiViewGridVisible by remember {
            derivedStateOf {
                uiState.activeSection == NavSection.MULTI_VIEW &&
                    !uiState.singlePlayer.isSinglePlayerOpen &&
                    uiState.multiView.tileChannels.isNotEmpty()
            }
        }
        val currentDesktopStrings by rememberUpdatedState(activeDesktopStrings)
        val currentVideoTitle by rememberUpdatedState(
            uiState.singlePlayer.title.takeIf { !sessionLocked && uiState.singlePlayer.isSinglePlayerOpen },
        )
        val useNativeLayer = DesktopMainWindowPolicies.useNativePlayerLayer(
            windows = Platform.isWindows(),
            optedIn = preferNativeHdrSurface,
            supported = !nativePeerFailed && remember(window) { supportsNativePlayerLayer(window) },
            playerOpen = uiState.singlePlayer.isSinglePlayerOpen,
            casting = uiState.cast.isConnected,
            locked = sessionLocked || uiState.isProfileSelectionRequired || uiState.isProfilePickerVisible,
        )
        LaunchedEffect(useNativeLayer) {
            rawPlaybackEngine.setNativeWidPreferred(0, useNativeLayer)
        }
        val videoSurfaceRenderer = remember(useNativeLayer) {
            @Composable { slotId: Int,
                          aspectMode: VideoAspectMode,
                          _: Boolean,
                          _: Boolean,
                          onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
                          modifier: Modifier ->
                val poppedOut = !popOutsSuppressed && isMultiViewGridVisible &&
                    (popOutMultiViewWorkspace || slotId in poppedOutTileIndices)
                if (poppedOut) {
                    LaunchedEffect(slotId, onBoundsChanged) { onBoundsChanged?.invoke(null) }
                    DesktopPoppedOutSlotPlaceholder(
                        slotId = slotId,
                        desktopStrings = currentDesktopStrings,
                        onReturnToGrid = {
                            if (popOutMultiViewWorkspace && slotId !in poppedOutTileIndices) {
                                popOutMultiViewWorkspace = false
                            } else {
                                poppedOutTileIndices = poppedOutTileIndices - slotId
                            }
                        },
                        modifier = modifier,
                    )
                } else if (useNativeLayer && slotId == 0 && onBoundsChanged != null) {
                    NativeVideoOpening(modifier, onBoundsChanged, currentVideoTitle)
                } else {
                    WindowsLiveVideoSurface(
                        engine = rawPlaybackEngine,
                        slotId = slotId,
                        aspectMode = aspectMode,
                        onBoundsChanged = onBoundsChanged,
                        modifier = modifier,
                        // Native rendering is owned by the stable parent below the control layer.
                        suppressNativeOverlay = true,
                        description = currentVideoTitle,
                    )
                }
            }
        }
        val savedSurfaceRenderer = remember {
            @Composable { player: PlatformSavedRecordingPlayer, modifier: Modifier ->
                WindowsSavedVideoSurface(
                    player = player,
                    aspectMode = VideoAspectMode.FIT,
                    modifier = modifier,
                )
            }
        }
        val pickingFolder = remember { AtomicBoolean(false) }
        val folderPickerLauncher: ((String?) -> Unit) -> Unit = remember(window, uiBridge) {
            picker@{ callback ->
                if (!pickingFolder.compareAndSet(false, true)) {
                    callback(null)
                    return@picker
                }
                ioScope.launch {
                    try {
                        val uriString = withContext(Dispatchers.IO) {
                            pickedFolderUriOrNull { uiBridge.pickDvrFolder(window) }
                        }
                        if (uriString != null) store.setDvrSafTreeUri(uriString)
                        callback(uriString)
                    } finally {
                        pickingFolder.set(false)
                    }
                }
            }
        }

        val localMediaFolderPickerLauncher: ((String?) -> Unit) -> Unit = remember(window, uiBridge) {
            { callback ->
                ioScope.launch {
                    val picked = withContext(Dispatchers.IO) {
                        pickedLocalMediaFolderOrNull { uiBridge.pickLocalMediaFolder(window) }?.absolutePath
                    }
                    callback(picked)
                }
            }
        }
        val localMediaFilePickerLauncher: ((String?) -> Unit) -> Unit = remember(window, uiBridge, services) {
            { callback ->
                ioScope.launch {
                    val picked = withContext(Dispatchers.IO) {
                        val file = uiBridge.pickLocalMediaFile(window)
                        if (file != null) {
                            services.localMediaAccessRegistry.authorizeSingleFile(file)
                            file.absolutePath
                        } else {
                            null
                        }
                    }
                    callback(picked)
                }
            }
        }

        val requestPairingReset: () -> Unit = remember { { showPairingReset = true } }

        CompositionLocalProvider(
            LocalDesktopPrimaryWindow provides window,
            LocalDialbirdPlatformUi provides uiBridge,
            LocalPlatformArtworkHost provides services.artworkHost,
            LocalPlatformVideoSurface provides videoSurfaceRenderer,
            LocalPlatformSavedVideoSurface provides savedSurfaceRenderer,
            LocalSavedRecordingPlayerFactory provides services.savedPlayerFactory,
            LocalLaunchDvrFolderPicker provides folderPickerLauncher,
            LocalLaunchLocalMediaFolderPicker provides localMediaFolderPickerLauncher,
            LocalLaunchLocalMediaFilePicker provides localMediaFilePickerLauncher,
            LocalRequestCompanionPairingReset provides requestPairingReset,
            LocalToggleFullscreen provides fullscreenState::toggleFullscreen,
            LocalDesktopDirectorySearch provides directorySearch,
            LocalDesktopMuteToggle provides toggleActiveSlotMute,
            LocalPlatformExtraOssComponents provides WindowsPlatformUiBridge.DESKTOP_EXTRA_OSS_COMPONENTS,
            LocalIsTvDevice provides false,
            LocalCanForceOrientation provides false,
            LocalMotionEnabled provides motionEnabled,
            LocalMinuteClockEpoch provides minuteClockEpochMs,
            LocalDialbirdLocale provides activeLocale,
        ) {
            ProvideAppResourceLocale(activeLocale) {
                DialbirdAppTheme(
                    palette = activePalette,
                    locale = activeLocale,
                ) {
                    // Keep guide and library state when a native player changes the Compose host.
                    val sectionStates = rememberSaveableStateHolder()
                    val appContent: @Composable () -> Unit = {
                        val rootBg = if (isPlaybackActiveForCursor) Color.Black else com.dialbird.app.ui.theme.LocalDialbirdColors.current.canvas
                        val volumeWheelEnabled = isPlaybackActiveForCursor && !sessionLocked && mediaInput.acceptsInput(uiState)
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(rootBg)
                                .desktopVolumeWheel(enabled = volumeWheelEnabled) { deltaY ->
                                    if (sessionLocked || !mediaInput.acceptsInput(store.uiState.value)) {
                                        return@desktopVolumeWheel null
                                    }
                                    adjustVolumeFromWheelDelta(
                                        scrollDeltaY = deltaY,
                                        uiBridge = uiBridge,
                                    )?.also(::showVolumeOsd)
                                },
                        ) {
                            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.End) {
                                Box(Modifier.weight(1f)) {
                                    DialbirdRootApp(viewModel = store, sectionStates = sectionStates)
                                }
                                // Measure the bar below the video so it can't cover tile names or the audio badge.
                                if (isMultiViewGridVisible && !fullscreenIdle) {
                                    val focusedIdx = uiState.multiView.focusedTileIndex
                                        .coerceIn(0, uiState.multiView.tileChannels.lastIndex)
                                    DesktopMultiViewPopOutBar(
                                        focusedTileIndex = focusedIdx,
                                        isTilePoppedOut = focusedIdx in poppedOutTileIndices,
                                        isWorkspacePoppedOut = popOutMultiViewWorkspace,
                                        desktopStrings = activeDesktopStrings,
                                        onTogglePopOutTile = { togglePopOutTile(focusedIdx) },
                                        onTogglePopOutWorkspace = { togglePopOutMultiViewWorkspace() },
                                        modifier = Modifier.padding(end = 16.dp, bottom = 8.dp),
                                    )
                                }
                            }

                            if (uiState.playerEngineUnavailable) {
                                val engineUnavailableText = remember(activeLocale) {
                                    services.strings.str(VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE)
                                }
                                DesktopPlayerEngineUnavailableBanner(
                                    message = engineUnavailableText,
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(top = 12.dp, start = 16.dp, end = 16.dp),
                                )
                            }

                            volumeOsdPercent?.let { pct ->
                                DesktopVolumeOsdPill(
                                    volumePercent = pct,
                                    desktopStrings = activeDesktopStrings,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(top = 24.dp, end = 24.dp),
                                )
                            }

                            if (canCopyPairingSecret && !showPairingReset) {
                                pairingFingerprint?.let { fingerprint ->
                                    com.dialbird.app.ui.AdaptiveDialogScaffold(
                                        title = "Dialbird DVR · TLS SHA-256",
                                        onDismissRequest = { pairingFingerprint = null },
                                        autoFocusCloseOnTv = true,
                                    ) {
                                        androidx.compose.foundation.text.selection.SelectionContainer {
                                            androidx.compose.material3.Text(
                                                text = fingerprint,
                                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                                style = androidx.compose.ui.text.TextStyle(
                                                    textDirection = androidx.compose.ui.text.style.TextDirection.Ltr,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                            if (showPairingReset) {
                                CompanionPairingResetDialog(
                                    allowed = canCopyPairingSecret,
                                    onReset = {
                                        pairingAllowedNow() && services.resetCompanionPairing()
                                    },
                                    onDismiss = { showPairingReset = false },
                                )
                            }
                        }
                    }
                    if (useNativeLayer) {
                        WindowsNativeWidCanvas(
                            engine = rawPlaybackEngine,
                            slotId = 0,
                            onBoundsChanged = null,
                            aspectMode = uiState.singlePlayer.aspectMode,
                            modifier = Modifier.fillMaxSize(),
                            focused = primaryFocused,
                            description = currentVideoTitle,
                            onUnavailable = { nativePeerFailed = true },
                        )
                        NativePlayerControls(
                            owner = window,
                            visible = isVisible && !windowState.isMinimized,
                            fullscreen = fullscreenState.isFullscreen,
                            onPreviewKeyEvent = desktopKeys,
                            onClose = closeMainWindow,
                            onFocus = {
                                primaryFocused = it
                                if (!it) fullscreenState.cancelPendingEscape()
                            },
                            onKeyEvent = fullscreenState::handleUnconsumedKey,
                            content = appContent,
                        )
                    } else {
                        appContent()
                    }
                }
            }
        }
    }

    DesktopPopOutWindows(
        uiState = uiState,
        playbackSlots = playbackSlots,
        rawPlaybackEngine = rawPlaybackEngine,
        store = store,
        onMediaKey = dispatchMediaKey,
        uiBridge = uiBridge,
        activePalette = activePalette,
        activeLocale = activeLocale,
        activeDesktopStrings = activeDesktopStrings,
        desktopWindowIcons = desktopWindowIcons,
        popOutMultiViewWorkspace = popOutMultiViewWorkspace,
        poppedOutTileIndices = poppedOutTileIndices,
        volumeOsdPercent = volumeOsdPercent,
        motionEnabled = motionEnabled,
        toggleMute = toggleActiveSlotMute,
        isSmtcHandlingActive = smtcHandlingActiveProvider,
        onVisibilityChanged = { window, visible ->
            visiblePopOuts = if (visible) visiblePopOuts + window else visiblePopOuts - window
        },
        onCloseWorkspace = { popOutMultiViewWorkspace = false },
        onReturnTile = { poppedOutTileIndices = poppedOutTileIndices - it },
        onPromoteFromWorkspace = {
            raiseMainWindowOnEdt()
            store.promoteMultiViewTileToFullscreen(it)
            popOutMultiViewWorkspace = false
        },
        onPromoteFromTile = {
            raiseMainWindowOnEdt()
            store.promoteMultiViewTileToFullscreen(it)
            poppedOutTileIndices = poppedOutTileIndices - it
        },
        onShowVolumeOsd = ::showVolumeOsd,
        suppressed = popOutsSuppressed,
        acceptsInput = { !sessionLocked && mediaInput.acceptsInput(store.uiState.value) },
    )
}

/**
 * Fail-safe desktop reduced-motion probe (`F02`):
 * - **Windows:** `user32.dll!SystemParametersInfoW(SPI_GETCLIENTAREAANIMATION)` (`0` = animations disabled).
 * - **Linux:** `gsettings get org.gnome.desktop.interface enable-animations` (`false` = animations disabled).
 * - **macOS:** `defaults read com.apple.universalaccess reduceMotion` (`1` = reduced motion).
 */
internal object DesktopReducedMotionProbe {
    private const val SPI_GETCLIENTAREAANIMATION = 0x1042
    private const val COMMAND_TIMEOUT_MS = 1_000L
    private const val MAX_STDOUT_BYTES = 256
    internal const val SUBPROCESS_PROBE_MIN_INTERVAL_MS = 10_000L

    private data class CachedProbeResult(val checkedAtMs: Long, val motionEnabled: Boolean)

    private val missingExecutables: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val cachedSubprocessResults: ConcurrentHashMap<DesktopOs, CachedProbeResult> = ConcurrentHashMap()

    internal fun clearCacheForTest() {
        missingExecutables.clear()
        cachedSubprocessResults.clear()
    }

    private interface Win32MotionUser32 : StdCallLibrary {
        fun SystemParametersInfoW(
            uiAction: Int,
            uiParam: Int,
            pvParam: IntByReference,
            fWinIni: Int,
        ): Boolean
    }

    private val win32User32: Win32MotionUser32? by lazy {
        if (!Platform.isWindows()) null
        else runCatching { Native.load("user32", Win32MotionUser32::class.java) }.getOrNull()
    }

    fun isMotionEnabled(os: DesktopOs = detectDesktopOs()): Boolean =
        isMotionEnabledInternal(os = os)

    internal fun isMotionEnabledInternal(
        os: DesktopOs = detectDesktopOs(),
        nowMs: () -> Long = ::monotonicNowMs,
        processStarter: (List<String>) -> Process = { cmd ->
            ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        },
    ): Boolean = when (os) {
        DesktopOs.WINDOWS -> runCatching {
            val api = win32User32 ?: return@runCatching true
            val enabled = IntByReference(1)
            if (api.SystemParametersInfoW(SPI_GETCLIENTAREAANIMATION, 0, enabled, 0)) {
                enabled.value != 0
            } else {
                true
            }
        }.getOrDefault(true)
        DesktopOs.LINUX -> probeSubprocessThrottled(
            os = os,
            command = listOf("gsettings", "get", "org.gnome.desktop.interface", "enable-animations"),
            parser = ::parseLinuxEnableAnimations,
            nowMs = nowMs,
            processStarter = processStarter,
        )
        DesktopOs.MACOS -> probeSubprocessThrottled(
            os = os,
            command = listOf("defaults", "read", "com.apple.universalaccess", "reduceMotion"),
            parser = ::parseMacOsReduceMotion,
            nowMs = nowMs,
            processStarter = processStarter,
        )
    }

    private fun probeSubprocessThrottled(
        os: DesktopOs,
        command: List<String>,
        parser: (String) -> Boolean?,
        nowMs: () -> Long,
        processStarter: (List<String>) -> Process,
    ): Boolean {
        val executable = command.firstOrNull().orEmpty()
        if (executable.isNotEmpty() && executable in missingExecutables) {
            return true
        }
        val now = nowMs()
        val cached = cachedSubprocessResults[os]
        if (cached != null && (now - cached.checkedAtMs) in 0L until SUBPROCESS_PROBE_MIN_INTERVAL_MS) {
            return cached.motionEnabled
        }
        val result = runBoundedStdout(command, processStarter)?.let(parser) ?: true
        cachedSubprocessResults[os] = CachedProbeResult(checkedAtMs = now, motionEnabled = result)
        return result
    }

    internal fun parseLinuxEnableAnimations(stdout: String): Boolean? =
        when (stdout.trim().trim('\'', '"').lowercase(Locale.ROOT)) {
            "true" -> true
            "false" -> false
            else -> null
        }

    internal fun parseMacOsReduceMotion(stdout: String): Boolean? =
        when (stdout.trim()) {
            "0" -> true
            "1" -> false
            else -> null
        }

    private fun runBoundedStdout(
        command: List<String>,
        processStarter: (List<String>) -> Process,
    ): String? {
        val executable = command.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        if (executable in missingExecutables) return null
        val process = try {
            processStarter(command)
        } catch (e: IOException) {
            if (DesktopOsDarkModeMonitor.isMissingExecutableError(e)) {
                missingExecutables.add(executable)
            }
            return null
        } catch (_: Throwable) {
            return null
        }
        return runCatching {
            try {
                process.outputStream.close()
                process.inputStream.use { input ->
                    val finished = process.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    if (!finished || process.exitValue() != 0) return@runCatching null
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(128)
                    while (out.size() < MAX_STDOUT_BYTES) {
                        val read = input.read(buf, 0, minOf(buf.size, MAX_STDOUT_BYTES - out.size()))
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                    out.toString(StandardCharsets.UTF_8)
                }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }.getOrNull()
    }
}
